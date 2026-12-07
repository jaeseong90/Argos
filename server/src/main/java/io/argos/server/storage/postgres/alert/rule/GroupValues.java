/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.rule;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code group_values} JSONB of {@code alert_states} and {@code alert_events} (PostgreSQL V031,
 * ADR-0011 C-295 (3)): the group-by values of a {@code metric_query} unit as a JSON object of
 * strings in the rule's group-by order; NULL for every other unit.
 */
final class GroupValues {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private GroupValues() {}

  /** The column text of a group, null for none. */
  static String toJson(Map<String, String> group) {
    if (group == null || group.isEmpty()) {
      return null;
    }
    ObjectNode o = JSON.createObjectNode();
    group.forEach(o::put);
    return JSON.writeValueAsString(o);
  }

  /**
   * The group of a column text (insertion order kept), empty for NULL or anything but an object.
   */
  static Map<String, String> fromJson(String text) {
    if (text == null || text.isBlank()) {
      return Map.of();
    }
    try {
      JsonNode n = JSON.readTree(text);
      if (n == null || !n.isObject()) {
        return Map.of();
      }
      Map<String, String> out = new LinkedHashMap<>();
      for (Map.Entry<String, JsonNode> e : n.properties()) {
        out.put(e.getKey(), e.getValue().isString() ? e.getValue().asString() : "");
      }
      return Collections.unmodifiableMap(out);
    } catch (RuntimeException e) {
      return Map.of();
    }
  }
}
