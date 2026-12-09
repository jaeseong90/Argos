/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import io.argos.server.ingest.hash.Xxh3;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.sql.SqlNormalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Execution plan documents of Database Monitoring (docs/21 sections 2, 3.1 and 6, ADR-0011 C-306).
 *
 * <ul>
 *   <li>{@link #mask}: the literals of the plan are masked before anything is kept. JSON plans
 *       (PostgreSQL {@code EXPLAIN (FORMAT JSON)}, MySQL {@code EXPLAIN FORMAT=JSON}, Oracle {@code
 *       V$SQL_PLAN} rows): every string value but the structural ones (node kinds, objects, index
 *       names) and plain numbers goes through the SQL normalizer ({@code Filter}, {@code Index
 *       Cond}, {@code attached_condition}, {@code ACCESS_PREDICATES}, ...). SQL Server showplan
 *       XML: {@link XmlMasker}.
 *   <li>{@link #signature}: the plan signature. The engine's plan hash when it has one (SQL Server
 *       {@code query_plan_hash}, Oracle {@code plan_hash_value}), else {@code xxh3_64} of the
 *       plan's structure: node kinds, objects, index names and the tree shape in document order, no
 *       costs and no row counts, so that the same plan with other estimates keeps its signature.
 *   <li>{@link #nodes}: the plan as a flat node table for the plan view.
 * </ul>
 *
 * <p>MySQL plans come in two JSON formats: version 1 ({@code query_block}, {@code table}, {@code
 * cost_info}) and version 2 (8.3 and later with {@code explain_json_format_version = 2}, the
 * default of 9.x: {@code query_plan} with {@code operation}, {@code access_type}, {@code
 * table_name}, {@code index_name}, {@code estimated_rows}, {@code estimated_total_cost} and child
 * {@code inputs}). In version 2 the {@code operation} text carries the conditions with their
 * literals, so it is masked like a condition (and then is part of the signature).
 */
public final class PlanDocuments {

  /** The largest plan document kept, in characters (a larger one is dropped and counted). */
  public static final int MAX_PLAN_CHARS = 512 * 1024;

  /** The most nodes of a node table. */
  static final int MAX_NODES = 2_000;

  /** String values kept as they are (structure, not expressions). */
  private static final Set<String> STRUCTURAL =
      Set.of(
          // PostgreSQL
          "Node Type",
          "Relation Name",
          "Schema",
          "Alias",
          "Index Name",
          "Join Type",
          "Strategy",
          "Parent Relationship",
          "Scan Direction",
          "Partial Mode",
          "Operation",
          "CTE Name",
          "Function Name",
          "Subplan Name",
          "Command",
          "Sort Method",
          "Sort Space Type",
          // MySQL
          "table_name",
          "access_type",
          "key",
          "possible_keys",
          "used_key_parts",
          "used_columns",
          "select_type",
          // MySQL JSON format 2 (8.3 and later; "operation" carries conditions and is masked)
          "index_name",
          "schema_name",
          "alias",
          "join_type",
          "join_algorithm",
          "query_type",
          "json_schema_version",
          // Oracle
          "OPERATION",
          "OPTIONS",
          "OBJECT_OWNER",
          "OBJECT_NAME",
          "OBJECT_ALIAS",
          "OBJECT_TYPE",
          "OPTIMIZER",
          "QBLOCK_NAME");

  /** The keys whose values make the structural signature. */
  private static final Set<String> SIGNATURE_KEYS =
      Set.of(
          "Node Type",
          "Relation Name",
          "Schema",
          "Index Name",
          "Join Type",
          "Strategy",
          "Parent Relationship",
          "Scan Direction",
          "Operation",
          "CTE Name",
          "Function Name",
          "table_name",
          "access_type",
          "key",
          "select_id",
          "operation",
          "index_name",
          "join_type",
          "join_algorithm",
          "OPERATION",
          "OPTIONS",
          "OBJECT_OWNER",
          "OBJECT_NAME",
          "ID",
          "PARENT_ID",
          "DEPTH");

  /** PostgreSQL condition keys shown as a node's detail. */
  private static final List<String> PG_DETAIL =
      List.of(
          "Index Cond",
          "Recheck Cond",
          "Filter",
          "Join Filter",
          "Hash Cond",
          "Merge Cond",
          "One-Time Filter",
          "TID Cond",
          "Sort Key",
          "Group Key");

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final SqlNormalizer NORMALIZER = SqlNormalizer.defaults();

  private PlanDocuments() {}

  /**
   * One node of a plan.
   *
   * @param id the node's number (document order from 0, or the engine's id)
   * @param parentId the parent's number, or null for the root
   * @param depth the depth from 0
   * @param operation the node kind ({@code Index Scan}, {@code Clustered Index Seek}, {@code TABLE
   *     ACCESS BY INDEX ROWID}, ...)
   * @param object the table or other object, or null
   * @param index the index, or null
   * @param estimatedRows the optimizer's row estimate, or null
   * @param totalCost the optimizer's cost up to this node, or null
   * @param detail the node's masked conditions, or null
   */
  public record PlanNode(
      int id,
      @Nullable Integer parentId,
      int depth,
      String operation,
      @Nullable String object,
      @Nullable String index,
      @Nullable Double estimatedRows,
      @Nullable Double totalCost,
      @Nullable String detail) {}

  /**
   * The masked plan, or null when the document cannot be read (it is then not kept).
   *
   * @param dialect the SQL normalizer dialect of the engine
   */
  public static @Nullable String mask(PlanFormat format, String plan, int dialect) {
    if (plan == null || plan.length() > MAX_PLAN_CHARS) {
      return null;
    }
    if (format == PlanFormat.SQLSERVER_XML) {
      return XmlMasker.mask(plan, dialect);
    }
    try {
      JsonNode root = JSON.readTree(plan);
      if (root == null || root.isMissingNode()) {
        return null;
      }
      return JSON.writeValueAsString(maskJson(root, null, dialect));
    } catch (JacksonException e) {
      return null;
    }
  }

  private static JsonNode maskJson(JsonNode node, @Nullable String key, int dialect) {
    JsonNodeFactory f = JsonNodeFactory.instance;
    if (node.isObject()) {
      ObjectNode out = f.objectNode();
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        out.set(e.getKey(), maskJson(e.getValue(), e.getKey(), dialect));
      }
      return out;
    }
    if (node.isArray()) {
      ArrayNode out = f.arrayNode();
      for (JsonNode v : node.values()) {
        out.add(maskJson(v, key, dialect));
      }
      return out;
    }
    if (node.isString()) {
      String s = node.asString();
      if (key != null && STRUCTURAL.contains(key)) {
        return node;
      }
      if (isNumber(s) || s.isBlank()) {
        return node;
      }
      return f.stringNode(maskExpression(s, dialect));
    }
    return node;
  }

  /** {@code s} through the SQL normalizer; {@code ?} when it cannot be read. */
  static String maskExpression(String s, int dialect) {
    String n = NORMALIZER.normalize(s, dialect);
    return n == null || SqlNormalizer.UNPARSED.equals(n) ? "?" : n;
  }

  private static boolean isNumber(String s) {
    int i = 0;
    int length = s.length();
    if (length == 0 || length > 40) {
      return false;
    }
    if (s.charAt(0) == '-' || s.charAt(0) == '+') {
      i++;
    }
    boolean digit = false;
    for (; i < length; i++) {
      char c = s.charAt(i);
      if (c >= '0' && c <= '9') {
        digit = true;
      } else if (c != '.' && c != 'e' && c != 'E' && c != '-' && c != '+') {
        return false;
      }
    }
    return digit;
  }

  /**
   * The plan signature (never 0).
   *
   * @param maskedPlan the masked document ({@link #mask})
   * @param vendorPlanHash the engine's plan hash, or null
   */
  public static long signature(
      PlanFormat format, String maskedPlan, @Nullable String vendorPlanHash) {
    if (vendorPlanHash != null && !vendorPlanHash.isBlank()) {
      return Xxh3.hash64("hash\u0000" + vendorPlanHash.strip());
    }
    StringBuilder shape = new StringBuilder(256);
    if (format == PlanFormat.SQLSERVER_XML) {
      for (PlanNode n : nodes(format, maskedPlan)) {
        shape.append(n.depth()).append('|').append(n.operation()).append('|');
        shape.append(n.object() == null ? "" : n.object()).append('|');
        shape.append(n.index() == null ? "" : n.index()).append(';');
      }
    } else {
      try {
        structure(JSON.readTree(maskedPlan), 0, shape);
      } catch (JacksonException e) {
        shape.append(maskedPlan);
      }
    }
    return Xxh3.hash64("shape\u0000" + format.name() + "\u0000" + shape);
  }

  private static void structure(JsonNode node, int depth, StringBuilder out) {
    if (node.isObject()) {
      Map<String, String> keys = new TreeMap<>();
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        JsonNode v = e.getValue();
        if (SIGNATURE_KEYS.contains(e.getKey()) && (v.isValueNode() || v.isArray())) {
          keys.put(e.getKey(), v.isArray() ? v.toString() : v.asString());
        }
      }
      if (!keys.isEmpty()) {
        out.append(depth).append(keys).append(';');
      }
      for (Map.Entry<String, JsonNode> e : node.properties()) {
        if (e.getValue().isContainer()) {
          structure(e.getValue(), depth + 1, out);
        }
      }
    } else if (node.isArray()) {
      for (JsonNode v : node.values()) {
        structure(v, depth, out);
      }
    }
  }

  /** The node table of a masked plan (empty when the document cannot be read). */
  public static List<PlanNode> nodes(PlanFormat format, String maskedPlan) {
    List<PlanNode> out = new ArrayList<>();
    try {
      switch (format) {
        case POSTGRESQL_JSON -> {
          JsonNode root = JSON.readTree(maskedPlan);
          JsonNode first = root.isArray() && root.size() > 0 ? root.get(0) : root;
          JsonNode plan = first.path("Plan");
          if (plan.isObject()) {
            pgNode(plan, null, 0, out);
          }
        }
        case MYSQL_JSON -> {
          JsonNode root = JSON.readTree(maskedPlan);
          JsonNode v2 = mysqlV2Plan(root);
          if (v2 != null) {
            mysqlV2Nodes(v2, null, 0, out);
          } else {
            mysqlNodes(root, null, 0, out);
          }
        }
        case ORACLE_ROWS_JSON -> oracleNodes(JSON.readTree(maskedPlan), out);
        case SQLSERVER_XML -> sqlServerNodes(maskedPlan, out);
      }
    } catch (RuntimeException e) {
      return out;
    }
    return out;
  }

  private static void pgNode(JsonNode n, @Nullable Integer parent, int depth, List<PlanNode> out) {
    if (out.size() >= MAX_NODES) {
      return;
    }
    int id = out.size();
    String object = text(n, "Relation Name");
    if (object == null) {
      object = text(n, "CTE Name");
    }
    if (object == null) {
      object = text(n, "Function Name");
    }
    String schema = text(n, "Schema");
    if (object != null && schema != null) {
      object = schema + "." + object;
    }
    String operation = text(n, "Node Type");
    String join = text(n, "Join Type");
    String strategy = text(n, "Strategy");
    if (join != null) {
      operation = operation + " (" + join + ")";
    } else if (strategy != null && !"Plain".equals(strategy)) {
      operation = operation + " (" + strategy + ")";
    }
    StringBuilder detail = new StringBuilder();
    for (String key : PG_DETAIL) {
      JsonNode v = n.path(key);
      if (v.isString() || v.isArray()) {
        if (detail.length() > 0) {
          detail.append("; ");
        }
        detail.append(key).append(": ").append(v.isArray() ? join(v) : v.asString());
      }
    }
    out.add(
        new PlanNode(
            id,
            parent,
            depth,
            operation == null ? "?" : operation,
            object,
            text(n, "Index Name"),
            number(n, "Plan Rows"),
            number(n, "Total Cost"),
            detail.length() == 0 ? null : detail.toString()));
    for (JsonNode child : n.path("Plans").values()) {
      pgNode(child, id, depth + 1, out);
    }
  }

  /**
   * The root operation of a MySQL JSON plan of format version 2 ({@code explain_json_format_version
   * = 2}, 8.3 and later, the default of 9.x): {@code query_plan} of a document with {@code
   * json_schema_version} 2.x, or the document itself when it is an operation without the wrapper;
   * null for a version 1 document ({@code query_block}).
   */
  static @Nullable JsonNode mysqlV2Plan(JsonNode root) {
    if (root == null || !root.isObject() || root.has("query_block")) {
      return null;
    }
    JsonNode plan = root.path("query_plan");
    if (plan.isObject()) {
      return plan;
    }
    String version = text(root, "json_schema_version");
    if ((version != null && version.startsWith("2")) || root.has("operation")) {
      return root;
    }
    return null;
  }

  /**
   * The nodes of a format 2 plan: each object with an {@code operation} is a node (its table,
   * index, estimated rows and total cost), its {@code inputs} (and any other nested operations) its
   * children.
   */
  private static void mysqlV2Nodes(
      JsonNode n, @Nullable Integer parent, int depth, List<PlanNode> out) {
    if (out.size() >= MAX_NODES) {
      return;
    }
    if (n.isArray()) {
      for (JsonNode v : n.values()) {
        mysqlV2Nodes(v, parent, depth, out);
      }
      return;
    }
    if (!n.isObject()) {
      return;
    }
    Integer here = parent;
    int nextDepth = depth;
    String operation = text(n, "operation");
    if (operation != null) {
      int id = out.size();
      String detail = text(n, "condition");
      if (detail == null) {
        detail = text(n, "lookup_condition");
      }
      out.add(
          new PlanNode(
              id,
              parent,
              depth,
              operation,
              text(n, "table_name"),
              text(n, "index_name"),
              number(n, "estimated_rows"),
              number(n, "estimated_total_cost"),
              detail));
      here = id;
      nextDepth = depth + 1;
    }
    JsonNode inputs = n.path("inputs");
    if (inputs.isContainer()) {
      mysqlV2Nodes(inputs, here, nextDepth, out);
    }
    for (Map.Entry<String, JsonNode> e : n.properties()) {
      if (!e.getKey().equals("inputs") && e.getValue().isContainer()) {
        mysqlV2Nodes(e.getValue(), here, nextDepth, out);
      }
    }
  }

  private static void mysqlNodes(
      JsonNode n, @Nullable Integer parent, int depth, List<PlanNode> out) {
    if (out.size() >= MAX_NODES) {
      return;
    }
    if (n.isArray()) {
      for (JsonNode v : n.values()) {
        mysqlNodes(v, parent, depth, out);
      }
      return;
    }
    if (!n.isObject()) {
      return;
    }
    Integer here = parent;
    int nextDepth = depth;
    if (n.has("table_name") || n.has("access_type")) {
      int id = out.size();
      JsonNode cost = n.path("cost_info");
      out.add(
          new PlanNode(
              id,
              parent,
              depth,
              "table " + (text(n, "access_type") == null ? "?" : text(n, "access_type")),
              text(n, "table_name"),
              text(n, "key"),
              number(n, "rows_examined_per_scan"),
              number(cost, "prefix_cost"),
              text(n, "attached_condition")));
      here = id;
      nextDepth = depth + 1;
    } else {
      for (Map.Entry<String, JsonNode> e : n.properties()) {
        String k = e.getKey();
        if ((k.endsWith("_operation") || k.equals("query_block") || k.equals("nested_loop"))
            && e.getValue().isContainer()) {
          int id = out.size();
          JsonNode cost = n.path("cost_info");
          out.add(
              new PlanNode(
                  id, parent, depth, k, null, null, null, number(cost, "query_cost"), null));
          mysqlNodes(e.getValue(), id, depth + 1, out);
        }
      }
      for (Map.Entry<String, JsonNode> e : n.properties()) {
        String k = e.getKey();
        if (!(k.endsWith("_operation") || k.equals("query_block") || k.equals("nested_loop"))
            && e.getValue().isContainer()) {
          mysqlNodes(e.getValue(), here, nextDepth, out);
        }
      }
      return;
    }
    for (Map.Entry<String, JsonNode> e : n.properties()) {
      if (e.getValue().isContainer() && !e.getKey().equals("cost_info")) {
        mysqlNodes(e.getValue(), here, nextDepth, out);
      }
    }
  }

  private static void oracleNodes(JsonNode rows, List<PlanNode> out) {
    for (JsonNode r : rows.values()) {
      if (out.size() >= MAX_NODES || !r.isObject()) {
        continue;
      }
      Double id = number(r, "ID");
      Double parent = number(r, "PARENT_ID");
      Double depth = number(r, "DEPTH");
      String operation = text(r, "OPERATION");
      String options = text(r, "OPTIONS");
      String owner = text(r, "OBJECT_OWNER");
      String name = text(r, "OBJECT_NAME");
      String type = text(r, "OBJECT_TYPE");
      String object = name == null ? null : owner == null ? name : owner + "." + name;
      boolean isIndex = type != null && type.toUpperCase(java.util.Locale.ROOT).contains("INDEX");
      StringBuilder detail = new StringBuilder();
      for (String key : List.of("ACCESS_PREDICATES", "FILTER_PREDICATES")) {
        String v = text(r, key);
        if (v != null) {
          if (detail.length() > 0) {
            detail.append("; ");
          }
          detail.append(key.equals("ACCESS_PREDICATES") ? "access: " : "filter: ").append(v);
        }
      }
      out.add(
          new PlanNode(
              id == null ? out.size() : id.intValue(),
              parent == null ? null : parent.intValue(),
              depth == null ? 0 : depth.intValue(),
              operation == null ? "?" : options == null ? operation : operation + " " + options,
              isIndex ? null : object,
              isIndex ? object : null,
              number(r, "CARDINALITY"),
              number(r, "COST"),
              detail.length() == 0 ? null : detail.toString()));
    }
  }

  /** The RelOp elements of a showplan, by nesting. */
  private static void sqlServerNodes(String xml, List<PlanNode> out) {
    Deque<Integer> stack = new ArrayDeque<>();
    int i = 0;
    while (i < xml.length() && out.size() < MAX_NODES) {
      int lt = xml.indexOf('<', i);
      if (lt < 0) {
        break;
      }
      int gt = endOfTag(xml, lt);
      if (gt < 0) {
        break;
      }
      String tag = xml.substring(lt, gt + 1);
      if (tag.startsWith("<RelOp") && (tag.length() > 6 && !isNameChar(tag.charAt(6)))) {
        int id = out.size();
        Integer parent = stack.peek();
        Double nodeId = parseDouble(attribute(tag, "NodeId"));
        out.add(
            new PlanNode(
                nodeId == null ? id : nodeId.intValue(),
                parent == null ? null : out.get(parent).id(),
                stack.size(),
                firstNonNull(attribute(tag, "PhysicalOp"), "?"),
                null,
                null,
                parseDouble(attribute(tag, "EstimateRows")),
                parseDouble(attribute(tag, "EstimatedTotalSubtreeCost")),
                attribute(tag, "LogicalOp")));
        if (!tag.endsWith("/>")) {
          stack.push(id);
        }
      } else if (tag.startsWith("</RelOp")) {
        stack.poll();
      } else if (tag.startsWith("<Object") && !stack.isEmpty()) {
        int index = stack.peek();
        PlanNode n = out.get(index);
        if (n.object() == null) {
          String table = attribute(tag, "Table");
          String schema = attribute(tag, "Schema");
          String object = table == null ? null : schema == null ? table : schema + "." + table;
          out.set(
              index,
              new PlanNode(
                  n.id(),
                  n.parentId(),
                  n.depth(),
                  n.operation(),
                  object,
                  attribute(tag, "Index"),
                  n.estimatedRows(),
                  n.totalCost(),
                  n.detail()));
        }
      }
      i = gt + 1;
    }
  }

  private static int endOfTag(String xml, int lt) {
    char quote = 0;
    for (int i = lt + 1; i < xml.length(); i++) {
      char c = xml.charAt(i);
      if (quote != 0) {
        if (c == quote) {
          quote = 0;
        }
      } else if (c == '"' || c == '\'') {
        quote = c;
      } else if (c == '>') {
        return i;
      }
    }
    return -1;
  }

  private static @Nullable String attribute(String tag, String name) {
    int i = 0;
    while (true) {
      int at = tag.indexOf(name + "=", i);
      if (at < 0) {
        return null;
      }
      if (at > 0 && isNameChar(tag.charAt(at - 1))) {
        i = at + name.length();
        continue;
      }
      int q = at + name.length() + 1;
      if (q >= tag.length()) {
        return null;
      }
      char quote = tag.charAt(q);
      if (quote != '"' && quote != '\'') {
        return null;
      }
      int close = tag.indexOf(quote, q + 1);
      return close < 0 ? null : XmlMasker.unescape(tag.substring(q + 1, close));
    }
  }

  private static boolean isNameChar(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == ':' || c == '-' || c == '.';
  }

  private static @Nullable Double parseDouble(@Nullable String s) {
    if (s == null) {
      return null;
    }
    try {
      double d = Double.parseDouble(s.strip());
      return Double.isFinite(d) ? d : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String firstNonNull(@Nullable String a, String b) {
    return a != null ? a : b;
  }

  private static @Nullable String text(JsonNode n, String key) {
    JsonNode v = n.path(key);
    return v.isString() && !v.asString().isEmpty() ? v.asString() : null;
  }

  private static @Nullable Double number(JsonNode n, String key) {
    JsonNode v = n.path(key);
    if (v.isNumber()) {
      double d = v.asDouble();
      return Double.isFinite(d) ? d : null;
    }
    if (v.isString()) {
      return parseDouble(v.asString());
    }
    return null;
  }

  private static String join(JsonNode array) {
    StringBuilder out = new StringBuilder();
    for (JsonNode v : array.values()) {
      if (out.length() > 0) {
        out.append(", ");
      }
      out.append(v.isString() ? v.asString() : v.toString());
    }
    return out.toString();
  }
}
