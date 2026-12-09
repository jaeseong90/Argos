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
 * T-API-365, T-API-366 and the active share of T-SV-378 (DSN-14-21, ADR-0011 C-319; 14 §4.9,
 * §4.10): the additive active-detail contract in the committed {@code docs/api/openapi.yaml}. A
 * list row and a push carry the current step as optional fields and never bind values; the single
 * transaction carries the SQL and at most 16 bind values, is PII-marked, audited and bounded; the
 * {@code active_profile} result is a structured profile (never raw text) whose collected strings
 * are untrusted.
 */
@Tag("req:C-319")
@Tag("req:SEC-128")
@Tag("req:DSN-14-21")
class ActiveDetailContractTest {

  private static final String DETAIL = "/api/v1/apps/{appId}/active/{txId}";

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

  private static boolean untrusted(JsonNode property) {
    return property.path("x-argos-untrusted").asBoolean(false);
  }

  @Test
  @DisplayName(
      "T-API-365 a list row carries the optional step_elapsed_ms, step_target, step_rows,"
          + " http_detail and sql_count (collected strings untrusted) and no bind value; the state"
          + " filter knows FETCH")
  void listRow() {
    JsonNode row = schema("ActiveTransaction");
    JsonNode props = row.path("properties");
    List<String> added =
        List.of("step_elapsed_ms", "step_target", "step_rows", "http_detail", "sql_count");
    assertThat(names(props)).containsAll(added);
    assertThat(strings(row.path("required")))
        .as("additive fields stay optional (DSN-14-01, an older agent sends none)")
        .doesNotContainAnyElementsOf(added);
    for (String name : List.of("step_target", "http_detail")) {
      assertThat(untrusted(props.path(name))).as(name + " is collected").isTrue();
    }
    assertThat(names(props))
        .as("bind values never travel in a list row or a push (SEC-128)")
        .doesNotContain("binds", "step_detail", "params", "sql_text");

    JsonNode list = operation("/api/v1/apps/{appId}/active", "get");
    assertThat(parameter(list, "state").path("description").asString()).contains("FETCH");
    assertThat(list.path("x-argos-limits").path("rows_max").asInt()).isEqualTo(2_000);
  }

  @Test
  @DisplayName(
      "T-API-365 GET /apps/{appId}/active/{txId}: viewer, instance required, PII-marked, audited"
          + " SENSITIVE_VIEW, x-argos-limits rows_max 1 (T-SV-378b), the row plus untrusted"
          + " sql_text and at most 16 untrusted binds, params_mode and step_detail_restricted")
  void singleTransaction() {
    JsonNode op = operation(DETAIL, "get");
    assertThat(op.path("x-argos-role").asString()).isEqualTo("viewer");
    assertThat(op.path("x-argos-pii").asString()).isEqualTo("view");
    assertThat(op.path("x-argos-audit").asString()).isEqualTo("SENSITIVE_VIEW");
    assertThat(op.path("x-argos-limits").path("rows_max").asInt()).isEqualTo(1);
    assertThat(strings(op.path("x-argos-source"))).contains("memory:active_snapshots");
    assertThat(parameter(op, "instance").path("required").asBoolean()).isTrue();
    assertThat(parameter(op, "txId").path("schema").path("pattern").asString())
        .isEqualTo("^[0-9]{1,20}$");
    assertThat(op.path("description").asString())
        .contains("pii.view", "masked_by_role", "step_detail_restricted", "404");

    JsonNode detail = schema("ActiveTransactionDetail");
    JsonNode props = detail.path("properties");
    assertThat(names(props))
        .containsAll(names(schema("ActiveTransaction").path("properties")))
        .contains("sql_text", "sql_truncated", "binds", "params_mode", "step_detail_restricted");
    assertThat(untrusted(props.path("sql_text"))).isTrue();
    JsonNode binds = props.path("binds");
    assertThat(untrusted(binds)).as("bind values are collected strings").isTrue();
    assertThat(binds.path("maxItems").asInt()).isEqualTo(16);
    assertThat(strings(binds.path("type"))).contains("array", "null");
    assertThat(props.path("step_detail_restricted").path("type").asString()).isEqualTo("boolean");
    assertThat(strings(detail.path("required"))).contains("step_detail_restricted", "params_mode");
  }

  @Test
  @DisplayName(
      "T-API-366 an active_profile result is a structured profile (approximate, captured_at,"
          + " total_steps, summarized, truncated, steps with running), its names, SQL, target,"
          + " URL and bind values untrusted; the command is in the closed list of the request")
  void profileResult() {
    JsonNode result = schema("CommandResultView").path("properties").path("active_profile");
    List<String> refs = new ArrayList<>();
    for (JsonNode alt : result.path("anyOf")) {
      refs.add(alt.path("$ref").asString(alt.path("type").asString()));
    }
    assertThat(refs)
        .as("null for every other command")
        .containsExactlyInAnyOrder("#/components/schemas/ActiveProfile", "null");

    JsonNode profile = schema("ActiveProfile");
    assertThat(strings(profile.path("required")))
        .contains(
            "tx_id",
            "captured_at",
            "elapsed_ms",
            "approximate",
            "total_steps",
            "summarized",
            "truncated",
            "steps");
    assertThat(profile.path("properties").path("steps").path("items").path("$ref").asString())
        .isEqualTo("#/components/schemas/ActiveProfileStep");

    JsonNode step = schema("ActiveProfileStep");
    JsonNode props = step.path("properties");
    assertThat(strings(step.path("required")))
        .contains("seq", "parent_seq", "type", "start_offset_ms", "elapsed_ms", "running");
    for (String name : List.of("name", "sql", "target", "url", "params")) {
      assertThat(untrusted(props.path(name))).as(name + " is collected").isTrue();
    }

    JsonNode post = operation("/api/v1/instances/{instanceId}/commands", "post");
    assertThat(post.path("description").asString())
        .contains("active_profile", "args.tx_id", "not_active");
    JsonNode get = operation("/api/v1/commands/{commandId}/result", "get");
    assertThat(get.path("description").asString())
        .contains("active_profile", "never as raw text", "SENSITIVE_VIEW");
  }
}
