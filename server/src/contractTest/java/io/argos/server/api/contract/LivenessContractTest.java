/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * T-API-360 and T-API-361 (DSN-14-21, ADR-0011 C-320 and C-321; 14 §4.3, §4.4): the additive
 * liveness contract in the committed {@code docs/api/openapi.yaml}. Instances carry the state
 * {@code BUSY}, {@code state_cause}, {@code state_since} and {@code liveness} as optional fields
 * (an older client that ignores them keeps working, DSN-14-01); every response that carries
 * collection {@code outages} also carries the BUSY-only {@code pauses}, with their own item schema.
 */
@Tag("req:C-320")
@Tag("req:C-321")
@Tag("req:DSN-14-21")
class LivenessContractTest {

  private static JsonNode document;

  @BeforeAll
  static void read() {
    String committed = OpenApiDocument.readCommitted();
    assertThat(committed).as(OpenApiDocument.COMMITTED).isNotNull();
    document = OpenApiDocument.readYaml(committed);
  }

  private static JsonNode schema(String name) {
    JsonNode s = document.path("components").path("schemas").path(name);
    assertThat(s.isObject()).as("components.schemas." + name).isTrue();
    return s;
  }

  private static List<String> names(JsonNode node) {
    List<String> out = new ArrayList<>();
    node.propertyNames().forEach(out::add);
    return out;
  }

  private static List<String> strings(JsonNode array) {
    List<String> out = new ArrayList<>();
    for (JsonNode v : array) {
      out.add(v.isNull() ? null : v.asString());
    }
    return out;
  }

  private static boolean nullable(JsonNode property) {
    return strings(property.path("type")).contains("null");
  }

  private static JsonNode operation(String path, String method) {
    JsonNode op = document.path("paths").path(path).path(method);
    assertThat(op.isObject()).as(method + " " + path).isTrue();
    return op;
  }

  private static JsonNode parameter(JsonNode op, String name) {
    for (JsonNode p : op.path("parameters")) {
      if (name.equals(p.path("name").asString())) {
        return p;
      }
    }
    throw new AssertionError("no parameter " + name);
  }

  @Test
  @DisplayName(
      "T-API-360 an instance carries state (with BUSY), and the optional state_cause, state_since"
          + " and liveness {gc_pause_max_ms_10m, heap_after_gc_pct, stall_max_ms_10m,"
          + " heartbeat_interval_s}, each nullable; the dashboard tile carries state_cause and"
          + " state_since; the map node status and the instance filter know BUSY")
  void instanceLiveness() {
    JsonNode instance = schema("Instance");
    JsonNode props = instance.path("properties");
    assertThat(names(props)).contains("state", "state_cause", "state_since", "liveness");
    assertThat(props.path("state_cause").path("type").asString()).isEqualTo("string");
    assertThat(props.path("state_since").path("format").asString()).isEqualTo("date-time");
    assertThat(props.path("liveness").path("$ref").asString())
        .isEqualTo("#/components/schemas/InstanceLiveness");
    List<String> required = strings(instance.path("required"));
    assertThat(required).contains("state");
    assertThat(required)
        .as("additive fields stay optional (DSN-14-01: older clients ignore them)")
        .doesNotContain("state_cause", "state_since", "liveness");

    JsonNode liveness = schema("InstanceLiveness").path("properties");
    assertThat(names(liveness))
        .containsExactlyInAnyOrder(
            "gc_pause_max_ms_10m", "heap_after_gc_pct", "stall_max_ms_10m", "heartbeat_interval_s");
    for (String name : names(liveness)) {
      assertThat(nullable(liveness.path(name))).as(name + " is null when unknown").isTrue();
    }

    JsonNode tile = schema("DashboardInstance");
    assertThat(names(tile.path("properties"))).contains("state", "state_cause", "state_since");
    assertThat(strings(tile.path("required"))).doesNotContain("state_cause", "state_since");

    assertThat(strings(schema("AppMapNode").path("properties").path("status").path("enum")))
        .containsExactlyInAnyOrder("UP", "WARN", "BUSY", "STALE", "DOWN", null);

    JsonNode list = operation("/api/v1/apps/{appId}/instances", "get");
    assertThat(parameter(list, "state").path("description").asString()).contains("BUSY");
    for (JsonNode op :
        List.of(
            list,
            operation("/api/v1/instances/{instanceId}", "get"),
            operation("/api/v1/apps", "get"))) {
      assertThat(op.path("description").asString())
          .contains("BUSY", "Suspected down", "state_cause", "DOWN > STALE > BUSY > WARN > UP")
          .doesNotContain("STALE after 60 s", "DOWN after 180 s");
    }
  }

  @Test
  @DisplayName(
      "T-API-361 every response with outages[] also has pauses[]: collection-health (required),"
          + " the dashboard and the query meta; a pause is {instance_id, from, to, cause,"
          + " max_pause_ms}")
  void pauses() {
    for (String name : List.of("CollectionHealth", "Dashboard", "QueryMeta")) {
      JsonNode props = schema(name).path("properties");
      assertThat(names(props)).as(name).contains("outages", "pauses");
      assertThat(props.path("pauses").path("type").asString()).as(name).isEqualTo("array");
    }
    JsonNode health = schema("CollectionHealth");
    assertThat(strings(health.path("required"))).contains("outages", "pauses");
    assertThat(health.path("properties").path("pauses").path("items").path("$ref").asString())
        .isEqualTo("#/components/schemas/Pause");
    assertThat(health.path("properties").path("outages").path("items").path("$ref").asString())
        .as("pauses have their own item schema: a pause is no outage")
        .isNotEqualTo("#/components/schemas/Pause");

    JsonNode pause = schema("Pause");
    assertThat(names(pause.path("properties")))
        .containsExactlyInAnyOrder("instance_id", "from", "to", "cause", "max_pause_ms");
    assertThat(strings(pause.path("required")))
        .containsExactlyInAnyOrder("instance_id", "from", "to", "cause", "max_pause_ms");
    assertThat(pause.path("properties").path("from").path("format").asString())
        .isEqualTo("date-time");
    assertThat(nullable(pause.path("properties").path("to"))).as("an open pause").isTrue();
    assertThat(nullable(pause.path("properties").path("max_pause_ms"))).isTrue();

    JsonNode query = schema("QueryMeta").path("properties").path("pauses").path("items");
    assertThat(query.path("$ref").asString()).isEqualTo("#/components/schemas/QueryPause");
    assertThat(names(schema("QueryPause").path("properties")))
        .containsExactlyInAnyOrder("instance_id", "from", "to", "cause", "max_pause_ms");

    assertThat(
            operation("/api/v1/apps/{appId}/collection-health", "get")
                .path("description")
                .asString())
        .contains("pauses", "BUSY");
  }
}
